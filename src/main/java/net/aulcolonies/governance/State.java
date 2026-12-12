package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Государство (G15, модуль G6): союз поселений с раисом и столицей. Чистая логика без классов Minecraft; хранение, сообщения и
 * связь с торговцем — в адаптере {@code VillageStates}, реестр всех государств мира — {@link States}.
 *
 * <p><b>Состав:</b> поселения-члены ({@link Member}) с тем, как они вошли (основатель, дочернее, союз), и последними известными
 * показателями ({@link Standing}: мэр, характер решающего мэра, еда, жильё, одобрение — по 0–100). Показатели обновляет
 * ежедневная проверка поселения с загруженной территорией; для выгруженного поселения государство использует последний
 * известный замер с днём замера. {@link #id} не меняется всю жизнь государства — на него опираются фракции (G16) и
 * дипломатия (G17).
 *
 * <p><b>Раис</b> — мэр поселения-члена (житель или игрок); выбирает совет мэров государства раз в {@link #TERM_DAYS} игровых
 * дней ({@link #elect}). Голосует мэр каждого поселения с известными показателями: игрок-мэр — сам ({@link #vote}), за
 * NPC-мэра и за не голосовавшего игрока — решающий NPC (заместитель игрока) по правилу: кандидат, чьё поселение показывает
 * лучшие нормированные показатели, где показатель по характеру голосующего весит вдвое ({@link Standing#score}). Ничья —
 * кандидат столицы, затем больший итог показателей, затем меньший UUID поселения. Столица — поселение раиса.
 *
 * <p><b>Неделя раиса</b> раз в {@link #WEEK_DAYS} дней ({@link #plan}): из балансов поселений (излишки и нехватки) —
 * до {@link #MAX_TRANSPORTS} заказов перевозки по {@link #MAX_LOAD} предметов из излишка в нехватку; их выполняет торговец
 * поселения-отправителя (P9) без оплаты.
 */
public record State(UUID id, long created, UUID capital, List<Member> members, int term, long termStart,
                    Optional<Rais> rais, Optional<Rais> deputy, Map<UUID, UUID> votes, List<Tally> ballot,
                    Optional<Long> week, List<Transport> transports) {
    /** Срок раиса в игровых днях. */
    public static final int TERM_DAYS = 28;
    /** Период недели раиса: сведение балансов и заказы перевозки. */
    public static final int WEEK_DAYS = 7;
    public static final int MAX_MEMBERS = 32;
    public static final int MAX_TRANSPORTS = 8;
    /** Предметов в одном заказе перевозки (одна ходка торговца). */
    public static final int MAX_LOAD = 64;
    /** Союз заключается только между поселениями не дальше стольких блоков (центры, одно измерение). */
    public static final int REACH = 256;
    /** Вес показателя, который важен характеру голосующего мэра (остальные — 1). */
    public static final int PREFERRED_WEIGHT = 2;

    /** Как поселение вошло в государство. */
    public enum Joined { FOUNDER, FOUNDED, ALLIANCE }

    /**
     * Последние известные показатели поселения-члена: день замера, мэр (игрок или житель, его имя), характер решающего
     * NPC-мэра (при мэре-игроке — заместителя), еда склада к норме, взрослые со своей кроватью, одобрение мэра — по 0–100.
     */
    public record Standing(long day, UUID mayor, boolean player, String name, MayorPolicy.Character character,
                           int food, int housing, int approval) {
        public Standing {
            Objects.requireNonNull(mayor, "mayor");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(character, "character");
            food = clamp(food);
            housing = clamp(housing);
            approval = clamp(approval);
        }

        /** Итог показателей без поправки на характер (0–300). */
        public int total() { return food + housing + approval; }

        /** Оценка поселения глазами голосующего: показатель его характера весит {@link #PREFERRED_WEIGHT}, у торговца — все равны. */
        public int score(MayorPolicy.Character voter) {
            int weightedFood = voter == MayorPolicy.Character.STEWARD ? PREFERRED_WEIGHT : 1;
            int weightedHousing = voter == MayorPolicy.Character.BUILDER ? PREFERRED_WEIGHT : 1;
            int weightedApproval = voter == MayorPolicy.Character.CAUTIOUS ? PREFERRED_WEIGHT : 1;
            return food * weightedFood + housing * weightedHousing + approval * weightedApproval;
        }

        private static int clamp(int value) { return Math.max(0, Math.min(100, value)); }
    }

    /** Поселение-член: когда и как вошло, основатель (у дочернего), последние показатели. */
    public record Member(UUID village, long joined, Joined via, Optional<UUID> parent, Optional<Standing> standing) {
        public Member {
            Objects.requireNonNull(village, "village");
            Objects.requireNonNull(via, "via");
        }

        Member withStanding(Standing value) { return new Member(village, joined, via, parent, Optional.of(value)); }
    }

    /** Раис или его заместитель: мэр поселения {@code village} на день выборов. */
    public record Rais(UUID village, UUID holder, boolean player, String name) {
        public Rais {
            Objects.requireNonNull(village, "village");
            Objects.requireNonNull(holder, "holder");
            Objects.requireNonNull(name, "name");
        }
    }

    /** Итог кандидата (мэра поселения {@code village}) на последних выборах раиса. */
    public record Tally(UUID village, String name, int votes, int total) {}

    /** Голос на выборах раиса: мэр поселения {@code voter} за мэра поселения {@code candidate}; {@code player} — голос игрока. */
    public record Vote(UUID voter, UUID candidate, boolean player) {}

    /**
     * Заказ перевозки недели раиса: из поселения {@code from} в {@code to}, сколько велено и сколько уже доставлено. Груз в
     * пути: {@code carrier} — торговец (UUID сущности), который его везёт, {@code loaded} — сколько он забрал со склада; так
     * после рестарта торговец довозит уже загруженное, а заказ не выдаётся второй раз.
     */
    public record Transport(long day, UUID from, UUID to, String item, int count, int delivered, Optional<UUID> carrier, int loaded) {
        public Transport {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(carrier, "carrier");
            if (count < 0 || delivered < 0 || loaded < 0) throw new IllegalArgumentException("negative transport");
            if (carrier.isEmpty()) loaded = 0;
        }

        public Transport(long day, UUID from, UUID to, String item, int count, int delivered) {
            this(day, from, to, item, count, delivered, Optional.empty(), 0);
        }

        public int remaining() { return Math.max(0, count - delivered); }

        /** Сколько ещё не доставлено и не в пути — столько можно поручить торговцу. */
        public int free() { return carrier.isPresent() ? 0 : remaining(); }

        Transport carried(Optional<UUID> by, int amount) { return new Transport(day, from, to, item, count, delivered, by, amount); }

        public boolean done() { return remaining() == 0; }
    }

    /** Баланс поселения для недели раиса: свободные излишки склада и что план запросов не закрывает сам (нужно от игрока). */
    public record Balance(UUID village, SortedMap<String, Long> surplus, SortedMap<String, Long> shortage) {
        public Balance {
            surplus = new TreeMap<>(surplus);
            shortage = new TreeMap<>(shortage);
        }
    }

    /** Итог выборов: новое состояние и голоса для объяснения; голосов нет — выборов не было (некого выбирать). */
    public record Outcome(State state, List<Vote> votes) {
        public Outcome { votes = List.copyOf(votes); }

        public boolean held() { return !votes.isEmpty(); }
    }

    public State {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(capital, "capital");
        members = List.copyOf(members);
        votes = Map.copyOf(votes);
        ballot = List.copyOf(ballot);
        transports = List.copyOf(transports);
    }

    /** Новое государство дочерней деревни (P11): основатель — столица, дочернее поселение — второй член; раиса выберут сразу. */
    public static State founded(UUID id, UUID parent, UUID child, long day, Optional<Standing> parentStanding) {
        return new State(id, day, parent, List.of(new Member(parent, day, Joined.FOUNDER, Optional.empty(), parentStanding),
                new Member(child, day, Joined.FOUNDED, Optional.of(parent), Optional.empty())),
                0, day, Optional.empty(), Optional.empty(), Map.of(), List.of(), Optional.empty(), List.of());
    }

    /** Новое государство союза двух независимых поселений; столица — предложившее союз {@code first}. */
    public static State allied(UUID id, UUID first, UUID second, long day) {
        return new State(id, day, first, List.of(new Member(first, day, Joined.FOUNDER, Optional.empty(), Optional.empty()),
                new Member(second, day, Joined.ALLIANCE, Optional.empty(), Optional.empty())),
                0, day, Optional.empty(), Optional.empty(), Map.of(), List.of(), Optional.empty(), List.of());
    }

    public boolean contains(UUID village) { return member(village).isPresent(); }

    public Optional<Member> member(UUID village) {
        return members.stream().filter(member -> member.village().equals(village)).findFirst();
    }

    /** День следующих выборов раиса. */
    public long electionDay() { return termStart + TERM_DAYS; }

    /**
     * Выборы пора проводить: срок истёк или раиса нет после выбытия. Первые выборы нового государства ждут, пока показатели
     * известны у всех поселений, но не дольше дня создания: иначе раисом без соперников стал бы мэр первого проверенного поселения.
     */
    public boolean electionDue(long day) {
        if (term == 0 && rais.isEmpty()) return day > created || members.stream().allMatch(member -> member.standing().isPresent());
        return rais.isEmpty() || day >= electionDay();
    }

    /** Неделя раиса пора: сведения балансов ещё не было или прошло {@link #WEEK_DAYS} дней. */
    public boolean weekDue(long day) { return week.isEmpty() || day >= week.get() + WEEK_DAYS; }

    State with(UUID capitalValue, List<Member> membersValue, Optional<Rais> raisValue, Optional<Rais> deputyValue, Map<UUID, UUID> votesValue) {
        return new State(id, created, capitalValue, membersValue, term, termStart, raisValue, deputyValue, votesValue, ballot, week, transports);
    }

    /** Новое поселение-член (дочернее или по союзу); при {@link #MAX_MEMBERS} членах и для уже члена — без изменений. */
    public State join(Member member) {
        if (contains(member.village()) || members.size() >= MAX_MEMBERS) return this;
        var list = new ArrayList<>(members);
        list.add(member);
        return with(capital, list, rais, deputy, votes);
    }

    /** Последние показатели поселения-члена. */
    public State standing(UUID village, Standing standing) {
        var list = new ArrayList<Member>();
        for (var member : members) list.add(member.village().equals(village) ? member.withStanding(standing) : member);
        return with(capital, list, rais, deputy, votes);
    }

    /** Голос игрока-мэра поселения {@code voter} за мэра поселения {@code candidate} (оба — члены); повторный голос заменяет прежний. */
    public State vote(UUID voter, UUID candidate) {
        if (!contains(voter) || !contains(candidate)) return this;
        var map = new HashMap<>(votes);
        map.put(voter, candidate);
        return with(capital, members, rais, deputy, map);
    }

    /**
     * Без поселений {@code gone} (заброшены или исчезли): их голоса и заказы снимаются; ушла столица — столица первое оставшееся
     * поселение; ушёл раис — его место занимает заместитель, если он из оставшихся, иначе раиса нет (выборы при следующей проверке).
     */
    public State without(Set<UUID> gone) {
        if (members.stream().noneMatch(member -> gone.contains(member.village()))) return this;
        var list = members.stream().filter(member -> !gone.contains(member.village())).toList();
        var deputyValue = deputy.filter(value -> !gone.contains(value.village()));
        var raisValue = rais.filter(value -> !gone.contains(value.village()));
        if (raisValue.isEmpty() && rais.isPresent()) {
            raisValue = deputyValue;
            deputyValue = Optional.empty();
        }
        var map = new HashMap<UUID, UUID>();
        votes.forEach((voter, candidate) -> { if (!gone.contains(voter) && !gone.contains(candidate)) map.put(voter, candidate); });
        UUID capitalValue = raisValue.map(Rais::village).orElse(gone.contains(capital) && !list.isEmpty() ? list.getFirst().village() : capital);
        var transportsValue = transports.stream().filter(order -> !gone.contains(order.from()) && !gone.contains(order.to())).toList();
        return new State(id, created, capitalValue, list, term, termStart, raisValue, deputyValue, map, ballot, week, transportsValue);
    }

    /** Раис-житель выбыл (умер, ушёл): его место занимает заместитель, иначе раиса нет и выборы проходят при следующей проверке. */
    public State vacate() {
        var next = deputy.filter(value -> rais.map(current -> !current.holder().equals(value.holder())).orElse(true));
        return with(next.map(Rais::village).orElse(capital), members, next, Optional.empty(), votes);
    }

    /**
     * Выборы раиса советом мэров на день {@code day}. Кандидаты и избиратели — поселения-члены с известными показателями. Новый
     * срок начинается в день выборов; голоса игроков снимаются; столица — поселение победителя. Без кандидатов — без изменений.
     */
    public Outcome elect(long day) {
        var known = members.stream().filter(member -> member.standing().isPresent()).toList();
        if (known.isEmpty()) return new Outcome(this, List.of());
        var ballots = new ArrayList<Vote>();
        var counts = new LinkedHashMap<UUID, Integer>();
        for (var member : known) counts.put(member.village(), 0);
        for (var voter : known) {
            var standing = voter.standing().get();
            var chosen = standing.player() ? Optional.ofNullable(votes.get(voter.village())).filter(counts::containsKey) : Optional.<UUID>empty();
            if (chosen.isPresent()) {
                ballots.add(new Vote(voter.village(), chosen.get(), true));
            } else {
                var best = known.stream().max(Comparator.<Member>comparingInt(member -> member.standing().get().score(standing.character()))
                        .thenComparing(Member::village, Comparator.reverseOrder())).orElseThrow();
                ballots.add(new Vote(voter.village(), best.village(), false));
            }
            counts.merge(ballots.getLast().candidate(), 1, Integer::sum);
        }
        var ranking = known.stream().sorted(Comparator.<Member>comparingInt(member -> -counts.get(member.village()))
                .thenComparing(member -> member.village().equals(capital) ? 0 : 1)
                .thenComparingInt(member -> -member.standing().get().total())
                .thenComparing(Member::village)).toList();
        var tallies = ranking.stream().map(member -> new Tally(member.village(), member.standing().get().name(),
                counts.get(member.village()), member.standing().get().total())).toList();
        var winner = rais(ranking.getFirst());
        var second = ranking.size() > 1 ? Optional.of(rais(ranking.get(1))) : Optional.<Rais>empty();
        var next = new State(id, created, winner.village(), members, term + 1, day, Optional.of(winner), second, Map.of(), tallies,
                week, transports);
        return new Outcome(next, ballots);
    }

    private static Rais rais(Member member) {
        var standing = member.standing().orElseThrow();
        return new Rais(member.village(), standing.mayor(), standing.player(), standing.name());
    }

    /**
     * Неделя раиса на день {@code day}: прежние заказы заменяются новыми. Нехватки обходятся по убыванию количества (затем UUID
     * поселения и предмет); отправитель — другое поселение с наибольшим оставшимся излишком того же предмета (ничья — меньший
     * UUID); количество — меньшее из нехватки, излишка и {@link #MAX_LOAD}. Не больше {@link #MAX_TRANSPORTS} заказов.
     */
    public State plan(List<Balance> balances, long day) {
        return new State(id, created, capital, members, term, termStart, rais, deputy, votes, ballot, Optional.of(day), transports(balances, day));
    }

    static List<Transport> transports(List<Balance> balances, long day) {
        var surplus = new TreeMap<UUID, TreeMap<String, Long>>();
        record Need(UUID village, String item, long count) {}
        var needs = new ArrayList<Need>();
        for (var balance : balances) {
            if (!contains(balances, balance.village())) continue;
            surplus.put(balance.village(), new TreeMap<>(balance.surplus()));
            balance.shortage().forEach((item, count) -> { if (count > 0) needs.add(new Need(balance.village(), item, count)); });
        }
        needs.sort(Comparator.comparingLong((Need need) -> -need.count()).thenComparing(Need::village).thenComparing(Need::item));
        var orders = new ArrayList<Transport>();
        for (var need : needs) {
            if (orders.size() >= MAX_TRANSPORTS) break;
            UUID from = null;
            long best = 0;
            for (var entry : surplus.entrySet()) {
                if (entry.getKey().equals(need.village())) continue;
                long available = entry.getValue().getOrDefault(need.item(), 0L);
                if (available > best) {
                    best = available;
                    from = entry.getKey();
                }
            }
            if (from == null) continue;
            int count = (int) Math.min(Math.min(need.count(), best), MAX_LOAD);
            surplus.get(from).put(need.item(), best - count);
            orders.add(new Transport(day, from, need.village(), need.item(), count, 0));
        }
        return orders;
    }

    private static boolean contains(List<Balance> balances, UUID village) {
        return balances.stream().filter(balance -> balance.village().equals(village)).count() == 1;
    }

    /**
     * Торговец поселения {@code from} доставил {@code count} предметов в {@code to}: сначала в заказ, который он везёт
     * ({@code carrier}; отметка груза снимается), остаток — в первые открытые подходящие заказы.
     */
    public State delivered(UUID from, UUID to, String item, int count, Optional<UUID> carrier) {
        var list = new ArrayList<Transport>();
        int left = Math.max(0, count);
        boolean changed = false;
        for (var order : transports) {
            if (carrier.isPresent() && order.carrier().equals(carrier) && order.from().equals(from) && order.to().equals(to) && order.item().equals(item)) {
                int add = Math.min(left, order.remaining());
                left -= add;
                list.add(new Transport(order.day(), order.from(), order.to(), order.item(), order.count(), order.delivered() + add));
                changed = true;
            } else {
                list.add(order);
            }
        }
        for (int i = 0; i < list.size() && left > 0; i++) {
            var order = list.get(i);
            if (order.from().equals(from) && order.to().equals(to) && order.item().equals(item) && order.free() > 0) {
                int add = Math.min(left, order.free());
                left -= add;
                list.set(i, new Transport(order.day(), order.from(), order.to(), order.item(), order.count(), order.delivered() + add));
                changed = true;
            }
        }
        if (!changed) return this;
        return new State(id, created, capital, members, term, termStart, rais, deputy, votes, ballot, week, list);
    }

    /** Без торговца: как {@link #delivered(UUID, UUID, String, int, Optional)} с пустым {@code carrier}. */
    public State delivered(UUID from, UUID to, String item, int count) {
        return count <= 0 ? this : delivered(from, to, item, count, Optional.empty());
    }

    /**
     * Торговец {@code carrier} забрал со склада {@code count} предметов по первому свободному подходящему заказу: заказ
     * отмечается грузом в пути. Без подходящего свободного заказа — без изменений.
     */
    public State load(UUID from, UUID to, String item, int count, UUID carrier) {
        if (count <= 0) return this;
        var list = new ArrayList<>(transports);
        for (int i = 0; i < list.size(); i++) {
            var order = list.get(i);
            if (order.from().equals(from) && order.to().equals(to) && order.item().equals(item) && order.free() > 0) {
                list.set(i, order.carried(Optional.of(carrier), Math.min(count, order.remaining())));
                return new State(id, created, capital, members, term, termStart, rais, deputy, votes, ballot, week, list);
            }
        }
        return this;
    }

    /** Торговец {@code carrier} вернул груз домой (или потерял): его отметки снимаются, заказы снова свободны. */
    public State unload(UUID carrier) {
        if (transports.stream().noneMatch(order -> order.carrier().filter(carrier::equals).isPresent())) return this;
        var list = transports.stream().map(order -> order.carrier().filter(carrier::equals).isPresent() ? order.carried(Optional.empty(), 0) : order).toList();
        return new State(id, created, capital, members, term, termStart, rais, deputy, votes, ballot, week, list);
    }

    /** Заказ, груз которого везёт торговец {@code carrier}. */
    public Optional<Transport> carried(UUID carrier) {
        return transports.stream().filter(order -> order.carrier().filter(carrier::equals).isPresent()).findFirst();
    }

    /** Открытые заказы перевозки, которые везёт торговец поселения {@code from}, в порядке недели раиса. */
    public List<Transport> open(UUID from) {
        return transports.stream().filter(order -> order.from().equals(from) && !order.done()).toList();
    }

    /**
     * Слияние с государством {@code other} (союз двух государств): поглощает государство с большим числом поселений (затем более
     * старое, затем с меньшим UUID); его раис, срок, столица, голоса и заказы остаются, поселения другого входят по союзу.
     */
    public State merge(State other) {
        var absorbing = absorbs(this, other) ? this : other;
        var absorbed = absorbing == this ? other : this;
        var list = new ArrayList<>(absorbing.members);
        for (var member : absorbed.members) {
            if (absorbing.contains(member.village())) continue;
            list.add(member);
        }
        return new State(absorbing.id, absorbing.created, absorbing.capital, list, absorbing.term, absorbing.termStart, absorbing.rais,
                absorbing.deputy, absorbing.votes, absorbing.ballot, absorbing.week, absorbing.transports);
    }

    private static boolean absorbs(State first, State second) {
        if (first.members.size() != second.members.size()) return first.members.size() > second.members.size();
        if (first.created != second.created) return first.created < second.created;
        return first.id.compareTo(second.id) <= 0;
    }
}

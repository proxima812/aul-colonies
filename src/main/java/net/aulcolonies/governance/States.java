package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Реестр государств мира (G15) и предложения союза. Чистая неизменяемая модель: каждое изменение возвращает новый реестр, адаптер
 * {@code VillageStates} сохраняет его целиком. Поселение входит не больше чем в одно государство; одиночное поселение —
 * без государства и без раиса.
 *
 * <p>Фракции (G16) лежат здесь же ({@link #factions}): цвет и имя государства или одиночного поселения по ключу
 * {@link #factionId}. Фракция без записи ещё не окрашена — адаптер выбирает её цвет при ближайшем обходе поселения.
 *
 * <p>Отношения между фракциями (G17) — {@link #relations} по паре тех же ключей; ключ переносится вместе с фракцией
 * ({@link #rekey}, распад государства в {@link #prune}), отношения исчезнувших фракций снимаются при очистке.
 */
public record States(List<State> states, List<Proposal> proposals, List<Faction> factions, List<Relation> relations) {
    public static final int MAX_STATES = 64;
    public static final int MAX_PROPOSALS = 32;
    /** Фракций в мире с сохранённым цветом и именем; остальные красятся по UUID ({@link Faction#initial}). */
    public static final int MAX_FACTIONS = 256;
    /** Предложение союза ждёт ответа столько игровых дней. */
    public static final int PROPOSAL_DAYS = 7;
    /** Отношений между фракциями в мире (G17); пары без событий и статуса не хранятся ({@link Diplomacy#idle}). */
    public static final int MAX_RELATIONS = 256;
    public static final States EMPTY = new States(List.of(), List.of(), List.of(), List.of());

    /** Предложение союза от главы стороны поселения {@code from} стороне поселения {@code to}: игрок {@code by}, день. */
    public record Proposal(UUID from, UUID to, UUID by, long day) {
        public Proposal {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(by, "by");
        }

        public boolean fresh(long today) { return today - day <= PROPOSAL_DAYS; }
    }

    /** Чем закончилась попытка союза. */
    public enum Union {
        /** Два независимых поселения образовали новое государство. */
        CREATED,
        /** Независимое поселение вошло в государство. */
        JOINED,
        /** Два государства слились. */
        MERGED,
        /** Оба уже в одном государстве. */
        SAME,
        /** Слишком много поселений или государств. */
        FULL
    }

    public record Allied(States states, Union union, Optional<State> state) {}

    public States {
        states = List.copyOf(states);
        proposals = List.copyOf(proposals);
        factions = List.copyOf(factions);
        relations = List.copyOf(relations);
    }

    /** Реестр без отношений (миры и тесты до G17). */
    public States(List<State> states, List<Proposal> proposals, List<Faction> factions) { this(states, proposals, factions, List.of()); }

    /** Реестр без фракций (миры и тесты до G16). */
    public States(List<State> states, List<Proposal> proposals) { this(states, proposals, List.of(), List.of()); }

    public boolean isEmpty() { return states.isEmpty() && proposals.isEmpty() && factions.isEmpty() && relations.isEmpty(); }

    /** Государство, в которое входит поселение. */
    public Optional<State> of(UUID village) {
        return states.stream().filter(state -> state.contains(village)).findFirst();
    }

    public Optional<State> byId(UUID id) {
        return states.stream().filter(state -> state.id().equals(id)).findFirst();
    }

    /**
     * Ключ фракции поселения (G16): {@link State#id} его государства или UUID самого одиночного поселения. Тот же ключ —
     * у отношений между фракциями (G17).
     */
    public UUID factionId(UUID village) {
        return of(village).map(State::id).orElse(village);
    }

    /** Сохранённая фракция по ключу {@link #factionId}; пусто — фракция ещё не окрашена. */
    public Optional<Faction> faction(UUID id) {
        return factions.stream().filter(faction -> faction.id().equals(id)).findFirst();
    }

    /** Реестр с этой фракцией (замена по {@link Faction#id} или добавление, если есть место). */
    public States with(Faction faction) {
        var list = new ArrayList<Faction>();
        boolean replaced = false;
        for (var existing : factions) {
            if (existing.id().equals(faction.id())) {
                list.add(faction);
                replaced = true;
            } else {
                list.add(existing);
            }
        }
        if (!replaced) {
            if (list.size() >= MAX_FACTIONS) return this;
            list.add(faction);
        }
        return new States(states, proposals, list, relations);
    }

    /**
     * Фракция {@code from} переходит к ключу {@code to} с тем же цветом и именем — когда одиночное поселение становится
     * государством. Если у {@code to} уже есть фракция, ничего не меняется.
     */
    public States rekey(UUID from, UUID to) {
        if (from.equals(to) || faction(to).isPresent()) return this;
        var list = factions.stream().map(faction -> faction.id().equals(from) ? faction.withId(to) : faction).toList();
        return new States(states, proposals, list, moved(relations, from, to));
    }

    /**
     * Отношения с ключом {@code from} переходят к {@code to} (G17) тем же шагом, что фракция: пара, ставшая парой фракции с
     * самой собой, и пара, которая у {@code to} уже есть, снимаются.
     */
    private static List<Relation> moved(List<Relation> relations, UUID from, UUID to) {
        if (from.equals(to)) return relations;
        var list = new ArrayList<Relation>();
        for (var relation : relations) {
            if (!relation.involves(from)) continue;
            var other = relation.other(from);
            if (other.equals(to) || relations.stream().anyMatch(existing -> existing.pair(to, other))) continue;
            list.add(relation.rekey(from, to));
        }
        var result = new ArrayList<Relation>();
        for (var relation : relations) if (!relation.involves(from)) result.add(relation);
        result.addAll(list);
        return result;
    }

    // ---- Отношения между фракциями (G17) ----

    /** Отношение фракций по их ключам {@link #factionId}; пусто — мир с оценкой 0. */
    public Optional<Relation> relation(UUID factionA, UUID factionB) {
        return relations.stream().filter(relation -> relation.pair(factionA, factionB)).findFirst();
    }

    /**
     * Статус между поселениями: по отношению их фракций; поселения одной фракции (одно государство или одна деревня) —
     * союзники.
     */
    public Relation.Status status(UUID villageA, UUID villageB) {
        var a = factionId(villageA);
        var b = factionId(villageB);
        if (a.equals(b)) return Relation.Status.ALLIANCE;
        return relation(a, b).map(Relation::status).orElse(Relation.Status.PEACE);
    }

    /** Отношения фракции {@code faction}. */
    public List<Relation> relationsOf(UUID faction) {
        return relations.stream().filter(relation -> relation.involves(faction)).toList();
    }

    /**
     * Реестр с этим отношением (замена по паре или добавление, если есть место); запись без значения ({@link Diplomacy#idle})
     * снимается.
     */
    public States with(Relation relation, long today) {
        var list = new ArrayList<Relation>();
        boolean replaced = false;
        boolean idle = Diplomacy.idle(relation, today);
        for (var existing : relations) {
            if (existing.pair(relation.first(), relation.second())) {
                if (!idle) list.add(relation);
                replaced = true;
            } else {
                list.add(existing);
            }
        }
        if (!replaced) {
            if (idle || list.size() >= MAX_RELATIONS) return this;
            list.add(relation);
        }
        return new States(states, proposals, factions, list);
    }

    /** Поселения стороны: все члены государства поселения или само одиночное поселение. */
    public Set<UUID> side(UUID village) {
        var result = new HashSet<UUID>();
        of(village).ifPresentOrElse(state -> state.members().forEach(member -> result.add(member.village())), () -> result.add(village));
        return result;
    }

    /** Реестр с этим государством (замена по {@link State#id} или добавление). */
    public States with(State state) {
        var list = new ArrayList<State>();
        boolean replaced = false;
        for (var existing : states) {
            if (existing.id().equals(state.id())) {
                list.add(state);
                replaced = true;
            } else {
                list.add(existing);
            }
        }
        if (!replaced) {
            if (list.size() >= MAX_STATES) return this;
            list.add(state);
        }
        return new States(list, proposals, factions, relations);
    }

    /** Изменить государство поселения, если оно есть. */
    public States update(UUID village, Function<State, State> change) {
        return of(village).map(state -> with(change.apply(state))).orElse(this);
    }

    private States without(UUID stateId) {
        return new States(states.stream().filter(state -> !state.id().equals(stateId)).toList(), proposals, factions, relations);
    }

    /**
     * Основание дочерней деревни (P11): она входит в государство основателя, а у одиночного основателя появляется новое
     * государство {@code newId} со столицей в нём и фракцией основателя (G16).
     */
    public States found(UUID newId, UUID parent, UUID child, long day, Optional<State.Standing> parentStanding) {
        if (of(child).isPresent()) return this;
        var state = of(parent);
        if (state.isPresent()) {
            return with(state.get().join(new State.Member(child, day, State.Joined.FOUNDED, Optional.of(parent), Optional.empty())));
        }
        var next = with(State.founded(newId, parent, child, day, parentStanding));
        return next.of(parent).isPresent() ? next.rekey(parent, newId) : next;
    }

    /**
     * Союз стороны {@code first} со стороной {@code second}: два одиночных — новое государство {@code newId} со столицей
     * {@code first} и его фракцией (G16); одиночное входит в государство другого; два государства сливаются
     * ({@link State#merge}). Предложения между сторонами снимаются.
     */
    public Allied ally(UUID first, UUID second, long day, UUID newId) {
        var a = of(first);
        var b = of(second);
        if (a.isPresent() && b.isPresent() && a.get().id().equals(b.get().id())) return new Allied(this, Union.SAME, a);
        int total = a.map(state -> state.members().size()).orElse(1) + b.map(state -> state.members().size()).orElse(1);
        if (total > State.MAX_MEMBERS) return new Allied(this, Union.FULL, Optional.empty());
        State result;
        Union union;
        States base = this;
        if (a.isEmpty() && b.isEmpty()) {
            if (states.size() >= MAX_STATES) return new Allied(this, Union.FULL, Optional.empty());
            result = State.allied(newId, first, second, day);
            union = Union.CREATED;
        } else if (a.isPresent() && b.isPresent()) {
            result = a.get().merge(b.get());
            base = without(a.get().id()).without(b.get().id());
            union = Union.MERGED;
        } else {
            var state = a.orElseGet(b::get);
            var joining = a.isPresent() ? second : first;
            result = state.join(new State.Member(joining, day, State.Joined.ALLIANCE, Optional.empty(), Optional.empty()));
            union = Union.JOINED;
        }
        var sides = new HashSet<UUID>();
        for (var member : result.members()) sides.add(member.village());
        var remaining = base.proposals.stream().filter(proposal -> !(sides.contains(proposal.from()) && sides.contains(proposal.to()))).toList();
        var next = new States(base.states, remaining, base.factions, base.relations).with(result);
        if (union == Union.CREATED && next.of(first).isPresent()) next = next.rekey(first, newId);
        return new Allied(next, union, Optional.of(result));
    }

    /** Свежее предложение союза от стороны поселения {@code from} стороне поселения {@code to}. */
    public Optional<Proposal> proposal(UUID from, UUID to, long today) {
        var fromSide = side(from);
        var toSide = side(to);
        return proposals.stream().filter(proposal -> proposal.fresh(today) && fromSide.contains(proposal.from()) && toSide.contains(proposal.to()))
                .findFirst();
    }

    /** Записать предложение союза (заменяет прежнее между теми же поселениями); устаревшие снимаются. */
    public States propose(Proposal proposal, long today) {
        var list = new ArrayList<Proposal>();
        for (var existing : proposals) {
            if (!existing.fresh(today)) continue;
            if (existing.from().equals(proposal.from()) && existing.to().equals(proposal.to())) continue;
            list.add(existing);
        }
        if (list.size() >= MAX_PROPOSALS) list.removeFirst();
        list.add(proposal);
        return new States(states, list, factions, relations);
    }

    /**
     * Без поселений, которых больше нет среди активных ({@code active}): они выходят из государств ({@link State#without}),
     * государство из одного поселения распускается; предложения с ними и устаревшие снимаются. Фракция остаётся у живого
     * государства и у активного одиночного поселения; фракция распущенного государства переходит к его последнему поселению.
     */
    public States prune(Set<UUID> active, long today) {
        var list = new ArrayList<State>();
        var colored = new ArrayList<>(factions);
        var related = relations;
        for (var state : states) {
            var gone = new HashSet<UUID>();
            for (var member : state.members()) if (!active.contains(member.village())) gone.add(member.village());
            var next = state.without(gone);
            if (next.members().size() >= 2) {
                list.add(next);
            } else if (next.members().size() == 1) {
                // Последнее поселение распущенного государства снова одиночное и сохраняет цвет и имя.
                var last = next.members().getFirst().village();
                if (colored.stream().noneMatch(faction -> faction.id().equals(last))) {
                    colored.replaceAll(faction -> faction.id().equals(state.id()) ? faction.withId(last) : faction);
                }
                // G17: и отношения государства — тоже.
                related = moved(related, state.id(), last);
            }
        }
        var remaining = proposals.stream().filter(proposal -> proposal.fresh(today) && active.contains(proposal.from())
                && active.contains(proposal.to())).toList();
        var stateIds = new HashSet<UUID>();
        var inState = new HashSet<UUID>();
        for (var state : list) {
            stateIds.add(state.id());
            for (var member : state.members()) inState.add(member.village());
        }
        var kept = colored.stream().filter(faction -> stateIds.contains(faction.id())
                || active.contains(faction.id()) && !inState.contains(faction.id())).toList();
        // G17: отношения — только между живыми фракциями (государство или активное одиночное поселение).
        java.util.function.Predicate<UUID> alive = id -> stateIds.contains(id) || active.contains(id) && !inState.contains(id);
        var relationsKept = related.stream().filter(relation -> alive.test(relation.first()) && alive.test(relation.second())).toList();
        return new States(list, remaining, kept, relationsKept);
    }
}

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
 */
public record States(List<State> states, List<Proposal> proposals) {
    public static final int MAX_STATES = 64;
    public static final int MAX_PROPOSALS = 32;
    /** Предложение союза ждёт ответа столько игровых дней. */
    public static final int PROPOSAL_DAYS = 7;
    public static final States EMPTY = new States(List.of(), List.of());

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
    }

    public boolean isEmpty() { return states.isEmpty() && proposals.isEmpty(); }

    /** Государство, в которое входит поселение. */
    public Optional<State> of(UUID village) {
        return states.stream().filter(state -> state.contains(village)).findFirst();
    }

    public Optional<State> byId(UUID id) {
        return states.stream().filter(state -> state.id().equals(id)).findFirst();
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
        return new States(list, proposals);
    }

    /** Изменить государство поселения, если оно есть. */
    public States update(UUID village, Function<State, State> change) {
        return of(village).map(state -> with(change.apply(state))).orElse(this);
    }

    private States without(UUID stateId) {
        return new States(states.stream().filter(state -> !state.id().equals(stateId)).toList(), proposals);
    }

    /**
     * Основание дочерней деревни (P11): она входит в государство основателя, а у одиночного основателя появляется новое
     * государство {@code newId} со столицей в нём.
     */
    public States found(UUID newId, UUID parent, UUID child, long day, Optional<State.Standing> parentStanding) {
        if (of(child).isPresent()) return this;
        var state = of(parent);
        if (state.isPresent()) {
            return with(state.get().join(new State.Member(child, day, State.Joined.FOUNDED, Optional.of(parent), Optional.empty())));
        }
        return with(State.founded(newId, parent, child, day, parentStanding));
    }

    /**
     * Союз стороны {@code first} со стороной {@code second}: два одиночных — новое государство {@code newId} со столицей
     * {@code first}; одиночное входит в государство другого; два государства сливаются ({@link State#merge}). Предложения между
     * сторонами снимаются.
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
        var next = new States(base.states, remaining).with(result);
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
        return new States(states, list);
    }

    /**
     * Без поселений, которых больше нет среди активных ({@code active}): они выходят из государств ({@link State#without}),
     * государство из одного поселения распускается; предложения с ними и устаревшие снимаются.
     */
    public States prune(Set<UUID> active, long today) {
        var list = new ArrayList<State>();
        for (var state : states) {
            var gone = new HashSet<UUID>();
            for (var member : state.members()) if (!active.contains(member.village())) gone.add(member.village());
            var next = state.without(gone);
            if (next.members().size() >= 2) list.add(next);
        }
        var remaining = proposals.stream().filter(proposal -> proposal.fresh(today) && active.contains(proposal.from())
                && active.contains(proposal.to())).toList();
        return new States(list, remaining);
    }
}

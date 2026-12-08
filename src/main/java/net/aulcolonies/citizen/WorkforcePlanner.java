package net.aulcolonies.citizen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Планировщик рабочей силы одного поселения: по жителям, спросу и квотам возвращает детерминированный список смен
 * ролей. Чистая логика без классов Minecraft; применяет смены адаптер {@code CitizenController}.
 *
 * <p>Правила (подробно — docs/PROFESSIONS.md):
 * <ol>
 *   <li>Закреплённые командой и негодные к работе жители не меняются; их рабочие роли засчитываются в спрос.</li>
 *   <li>Цель профессии — меньшее из спроса и квоты. Незакреплённые годные жители делятся между профессиями: сначала
 *   по предпочтению (ванильный фермер — фермер), затем по порядку списка спроса — это и есть приоритет.</li>
 *   <li>Роли сначала получают жители без роли ({@link Profession#UNASSIGNED}); при выборе кандидата житель,
 *   предпочитающий другую профессию, идёт последним, при равенстве — меньший UUID.</li>
 *   <li>Если жителей без роли не осталось, а доля профессии не набрана, переназначается не больше одного работника
 *   профессии с избытком (сверх её доли) за проход и не чаще {@link Input#reassignInterval()} тиков.</li>
 *   <li>Работник без спроса сохраняет роль: смена роли бросает текущую работу вместе с грузом в инвентаре,
 *   поэтому он остаётся резервом, который планировщик переназначит, когда его доля понадобится другой профессии.</li>
 *   <li>Профессии вне списка спроса планировщик не трогает: жители с такой ролью не получают и не теряют её
 *   автоматически, пока для профессии нет строки спроса.</li>
 * </ol>
 */
public final class WorkforcePlanner {
    /** Не чаще одного переназначения в поселении за этот интервал, тики. */
    public static final int REASSIGN_INTERVAL_TICKS = 1200;
    /** Значение {@link Input#lastReassign()}, если переназначений ещё не было. */
    public static final long NEVER = Long.MIN_VALUE;

    /**
     * Житель поселения. {@code pinned} — роль назначена командой; {@code eligible} — годен к работе (взрослый, не nitwit);
     * {@code preferred} — профессия, которую житель получает первым (ванильный фермер — фермер), или {@code null}.
     */
    public record Citizen(UUID id, Profession role, boolean pinned, boolean eligible, Profession preferred) {
        public Citizen {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(role, "role");
            if (preferred == Profession.UNASSIGNED) throw new IllegalArgumentException("UNASSIGNED cannot be preferred");
        }

        public Citizen(UUID id, Profession role, boolean pinned, boolean eligible) {
            this(id, role, pinned, eligible, null);
        }

        /** Планировщик может назначить или переназначить этого жителя. */
        boolean flexible() { return !pinned && eligible; }
    }

    /** Спрос профессии: сколько работников нужно поселению и квота конфигурации. Порядок в списке спроса — приоритет. */
    public record Demand(Profession profession, int wanted, int quota) {
        public Demand {
            Objects.requireNonNull(profession, "profession");
            if (profession == Profession.UNASSIGNED) throw new IllegalArgumentException("UNASSIGNED has no demand");
            if (wanted < 0 || quota < 0) throw new IllegalArgumentException("Negative demand or quota for " + profession);
        }

        /** Сколько работников профессии планировщик стремится иметь: спрос, но не больше квоты. */
        public int target() { return Math.min(wanted, quota); }
    }

    /**
     * Вход одного прохода. {@code now} и {@code lastReassign} — монотонные тики адаптера; {@code lastReassign} —
     * тик последнего переназначения в этом поселении или {@link #NEVER}.
     */
    public record Input(List<Citizen> citizens, List<Demand> demand, long now, long lastReassign, int reassignInterval) {
        public Input {
            citizens = List.copyOf(citizens);
            demand = List.copyOf(demand);
            if (reassignInterval < 0) throw new IllegalArgumentException("Negative reassign interval");
            var ids = new HashSet<UUID>();
            for (var citizen : citizens) {
                if (!ids.add(citizen.id())) throw new IllegalArgumentException("Duplicate citizen " + citizen.id());
            }
            var professions = new HashSet<Profession>();
            for (var entry : demand) {
                if (!professions.add(entry.profession())) throw new IllegalArgumentException("Duplicate demand " + entry.profession());
            }
        }

        /** Защита от дёрганья: переназначение разрешено, если с прошлого прошло не меньше интервала. */
        public boolean reassignAllowed() { return lastReassign == NEVER || now - lastReassign >= reassignInterval; }
    }

    public enum Reason {
        /** Житель без роли получил профессию. */
        ASSIGN,
        /** Работник профессии с избытком переведён туда, где не хватает работников. */
        REASSIGN
    }

    public record Assignment(UUID citizen, Profession from, Profession to, Reason reason) {}

    /** Смены ролей в порядке применения и недобор по профессиям после них (цель минус работники; только больше нуля). */
    public record Result(List<Assignment> assignments, Map<Profession, Integer> unmet) {
        public Result {
            assignments = List.copyOf(assignments);
            var copy = new EnumMap<Profession, Integer>(Profession.class);
            copy.putAll(unmet);
            unmet = Collections.unmodifiableMap(copy);
        }

        public boolean reassigned() { return assignments.stream().anyMatch(assignment -> assignment.reason() == Reason.REASSIGN); }
    }

    private WorkforcePlanner() {}

    public static Result plan(Input input) {
        Objects.requireNonNull(input, "input");
        var citizens = new ArrayList<>(input.citizens());
        citizens.sort(Comparator.comparing(Citizen::id));
        // Приоритет — порядок списка спроса; профессий вне списка планировщик не касается.
        var order = new ArrayList<Profession>();
        var target = new EnumMap<Profession, Integer>(Profession.class);
        for (var demand : input.demand()) {
            order.add(demand.profession());
            target.put(demand.profession(), demand.target());
        }
        var fixed = new EnumMap<Profession, Integer>(Profession.class);
        var flexible = new ArrayList<Citizen>();
        var roles = new HashMap<UUID, Profession>();
        for (var citizen : citizens) {
            boolean managed = citizen.role() == Profession.UNASSIGNED || target.containsKey(citizen.role());
            if (citizen.flexible() && managed) {
                flexible.add(citizen);
                roles.put(citizen.id(), citizen.role());
            } else if (citizen.role() != Profession.UNASSIGNED && managed) {
                fixed.merge(citizen.role(), 1, Integer::sum);
            }
        }
        var share = shares(order, target, fixed, flexible);
        var current = new EnumMap<Profession, Integer>(Profession.class);
        for (var role : roles.values()) if (role != Profession.UNASSIGNED) current.merge(role, 1, Integer::sum);
        var assignments = new ArrayList<Assignment>();

        // 1. Жители без роли — по приоритету профессий.
        for (var profession : order) {
            while (current.getOrDefault(profession, 0) < share.get(profession)) {
                var candidate = best(flexible, roles, Profession.UNASSIGNED, profession);
                if (candidate == null) break;
                roles.put(candidate.id(), profession);
                current.merge(profession, 1, Integer::sum);
                assignments.add(new Assignment(candidate.id(), Profession.UNASSIGNED, profession, Reason.ASSIGN));
            }
        }

        // 2. Свободных не осталось: одно переназначение из наименее важной профессии с избытком в самую важную с недобором.
        if (input.reassignAllowed()) {
            Profession wanted = null;
            for (var profession : order) {
                if (current.getOrDefault(profession, 0) < share.get(profession)) { wanted = profession; break; }
            }
            Profession donor = null;
            for (int i = order.size() - 1; wanted != null && i >= 0; i--) {
                var profession = order.get(i);
                if (current.getOrDefault(profession, 0) > share.get(profession)) { donor = profession; break; }
            }
            if (donor != null) {
                var worker = best(flexible, roles, donor, wanted);
                roles.put(worker.id(), wanted);
                current.merge(donor, -1, Integer::sum);
                current.merge(wanted, 1, Integer::sum);
                assignments.add(new Assignment(worker.id(), donor, wanted, Reason.REASSIGN));
            }
        }

        var unmet = new EnumMap<Profession, Integer>(Profession.class);
        for (var profession : order) {
            int missing = target.get(profession) - fixed.getOrDefault(profession, 0) - current.getOrDefault(profession, 0);
            if (missing > 0) unmet.put(profession, missing);
        }
        return new Result(assignments, unmet);
    }

    /**
     * Доля незакреплённых годных жителей для каждой профессии: сначала жители со своим предпочтением, затем остаток
     * по приоритету. Сумма долей не больше числа таких жителей.
     */
    private static Map<Profession, Integer> shares(List<Profession> order, Map<Profession, Integer> target,
                                                   Map<Profession, Integer> fixed, List<Citizen> flexible) {
        var need = new EnumMap<Profession, Integer>(Profession.class);
        var share = new EnumMap<Profession, Integer>(Profession.class);
        int available = flexible.size();
        for (var profession : order) {
            int wanted = Math.max(0, target.get(profession) - fixed.getOrDefault(profession, 0));
            need.put(profession, wanted);
            int preferring = (int) flexible.stream().filter(citizen -> citizen.preferred() == profession).count();
            int reserved = Math.min(wanted, preferring);
            share.put(profession, reserved);
            available -= reserved;
        }
        for (var profession : order) {
            int extra = Math.min(need.get(profession) - share.get(profession), available);
            share.merge(profession, extra, Integer::sum);
            available -= extra;
        }
        return share;
    }

    /**
     * Лучший кандидат с ролью {@code from} для профессии {@code to}: сначала предпочитающий её, затем без предпочтения,
     * затем предпочитающий другую; предпочитающий свою нынешнюю профессию уходит из неё последним. При равенстве —
     * меньший UUID ({@code flexible} уже отсортирован).
     */
    private static Citizen best(List<Citizen> flexible, Map<UUID, Profession> roles, Profession from, Profession to) {
        Citizen best = null;
        int bestRank = Integer.MAX_VALUE;
        for (var citizen : flexible) {
            if (roles.get(citizen.id()) != from) continue;
            int rank = citizen.preferred() == to ? 0
                    : citizen.preferred() == null ? 1
                    : citizen.preferred() == from ? 3 : 2;
            if (rank < bestRank) {
                best = citizen;
                bestRank = rank;
            }
        }
        return best;
    }
}

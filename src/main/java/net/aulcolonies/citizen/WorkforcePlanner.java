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
import java.util.stream.LongStream;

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
 *   профессии с избытком (сверх её доли) за проход и не чаще {@link Input#reassignInterval()} тиков. Так в маленьком
 *   поселении один житель по очереди закрывает работы нескольких профессий.</li>
 *   <li>Работник без спроса сохраняет роль и остаётся резервом: планировщик переназначит его, когда его доля
 *   понадобится другой профессии. Груз прежней роли при смене сдаёт на склад адаптер, а не новая работа.</li>
 *   <li>Профессии вне списка спроса планировщик не трогает: жители с такой ролью не получают и не теряют её
 *   автоматически, пока для профессии нет строки спроса.</li>
 * </ol>
 *
 * <p>Спрос по заказам работ (управляемое поселение) считают {@link #gatherers(long)} и {@link #crafters(int)}.
 */
public final class WorkforcePlanner {
    /** Не чаще одного переназначения в поселении за этот интервал, тики. */
    public static final int REASSIGN_INTERVAL_TICKS = 1200;
    /** Значение {@link Input#lastReassign()}, если переназначений ещё не было. */
    public static final long NEVER = Long.MIN_VALUE;
    /**
     * Сколько заказанных предметов добычи приходится на одного лесоруба или фермера: стопка. Лесоруб сдаёт брёвна
     * рейсами до 48 штук, стопка — один-два рейса; больший объём заказов зовёт ещё одного работника, но не больше квоты.
     * Начальное значение, не баланс.
     */
    public static final long ITEMS_PER_GATHERER = 64;
    /** Взрослых на одного лесоруба или фермера в квоте от населения (R2). Начальное значение, не баланс. */
    public static final int ADULTS_PER_GATHERER = 4;
    /** Взрослых на одного работника остальных профессий в квоте от населения (R2). Начальное значение, не баланс. */
    public static final int ADULTS_PER_WORKER = 6;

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

    /**
     * Спрос лесорубов или фермеров управляемого поселения по сумме заказанных предметов их профессии: без заказов — 0,
     * иначе по одному работнику на каждые {@link #ITEMS_PER_GATHERER} предметов с округлением вверх. Верх задаёт квота
     * ({@link Demand#target()}).
     */
    public static int gatherers(long ordered) {
        if (ordered < 0) throw new IllegalArgumentException("Negative ordered volume: " + ordered);
        long workers = ordered / ITEMS_PER_GATHERER + (ordered % ITEMS_PER_GATHERER == 0 ? 0 : 1);
        return (int) Math.min(workers, Integer.MAX_VALUE);
    }

    /**
     * Спрос ремесленников управляемого поселения: по одному на заказ изготовления. Заказ захватывает один ремесленник,
     * поэтому второй на том же заказе не поможет. Верх задаёт квота ({@link Demand#target()}).
     */
    public static int crafters(int orders) {
        if (orders < 0) throw new IllegalArgumentException("Negative order count: " + orders);
        return orders;
    }

    /** Взрослых на одного воина в спросе (M3). Начальное значение, не баланс. */
    public static final int ADULTS_PER_WARRIOR = 8;
    /** Сколько воинов добавляет к спросу рейд у деревни (M3). Начальное значение, не баланс. */
    public static final int RAID_WARRIORS = 2;

    /**
     * Спрос воинов (M3): один на {@link #ADULTS_PER_WARRIOR} взрослых, но не меньше одного, и ещё {@link #RAID_WARRIORS}
     * во время рейда — и не больше, чем есть оружия ближнего боя на складе и в руках воинов: безоружный воин не дерётся.
     * Верх задаёт квота ({@link Demand#target()}).
     */
    public static int warriors(int adults, boolean raid, long weapons) {
        if (adults < 0 || weapons < 0) throw new IllegalArgumentException("Negative adults or weapons: " + adults + ", " + weapons);
        if (adults == 0 || weapons == 0) return 0;
        long wanted = Math.max(1, adults / ADULTS_PER_WARRIOR) + (raid ? RAID_WARRIORS : 0);
        return (int) Math.min(wanted, weapons);
    }

    /** Взрослых на одного лучника в спросе (M5). Начальное значение, не баланс. */
    public static final int ADULTS_PER_ARCHER = 8;
    /** Сколько лучников добавляет к спросу рейд у деревни (M5). Начальное значение, не баланс. */
    public static final int RAID_ARCHERS = 1;

    /**
     * Спрос лучников (M5): один на {@link #ADULTS_PER_ARCHER} взрослых, но не меньше одного, и ещё {@link #RAID_ARCHERS}
     * во время рейда — и не больше, чем луков на складе и в руках лучников. Стрелы спрос не ограничивают: их заказывает
     * норма запаса, а лучник без стрел ждёт их у склада. Верх задаёт квота ({@link Demand#target()}).
     */
    public static int archers(int adults, boolean raid, long bows) {
        if (adults < 0 || bows < 0) throw new IllegalArgumentException("Negative adults or bows: " + adults + ", " + bows);
        if (adults == 0 || bows == 0) return 0;
        long wanted = Math.max(1, adults / ADULTS_PER_ARCHER) + (raid ? RAID_ARCHERS : 0);
        return (int) Math.min(wanted, bows);
    }

    /**
     * Квота профессии с учётом населения (R2): по одному работнику на {@code adultsPerWorker} взрослых с округлением вниз,
     * но не меньше одного и не больше квоты конфигурации. Маленькая деревня не отдаёт всех жителей одной профессии и
     * при этом ведёт себя как до R2; квота 0 выключает профессию.
     */
    public static int quota(int configured, int adults, int adultsPerWorker) {
        if (configured < 0 || adults < 0) throw new IllegalArgumentException("Negative quota or adults: " + configured + ", " + adults);
        if (adultsPerWorker <= 0) throw new IllegalArgumentException("Adults per worker must be positive: " + adultsPerWorker);
        return Math.min(configured, Math.max(1, adults / adultsPerWorker));
    }

    /** Сумма заказанных предметов с насыщением: огромные заказы не переполняют счёт спроса. */
    public static long volume(LongStream counts) {
        return counts.reduce(0, (total, count) -> {
            if (count < 0) throw new IllegalArgumentException("Negative ordered count: " + count);
            return count > Long.MAX_VALUE - total ? Long.MAX_VALUE : total + count;
        });
    }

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

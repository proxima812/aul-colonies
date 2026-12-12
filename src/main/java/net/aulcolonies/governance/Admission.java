package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Приём игроков в деревню (G11, docs/GOVERNANCE_PLAN.md): режим вступления, заявки и недавно исключённые. Чистые правила без
 * классов Minecraft; дни — номера игровых дней {@code gameTime / 24000}.
 *
 * <p>В режиме {@link Mode#OPEN} (по умолчанию, как в G2) игрок вступает сам. В режиме {@link Mode#APPLICATION}
 * {@code /aul village join} подаёт заявку, а мэр (или оператор) её принимает либо отклоняет. Исключённый игрок
 * {@link #EXCLUSION_DAYS} дней вступает только по заявке и в открытом режиме — иначе исключение ничего бы не значило.
 * Заявка без ответа дольше {@link #APPLICATION_DAYS} дней снимается. Принятая заявка, которую игрок ещё не подтвердил
 * вступлением (его не было на сервере), действует столько же.
 */
public record Admission(Mode mode, List<Applicant> applicants, List<Excluded> excluded) {
    /** Наибольшее число ожидающих заявок на деревню. */
    public static final int MAX_APPLICANTS = 16;
    /** Сколько игровых дней живёт заявка без ответа (и принятая, но не подтверждённая вступлением). */
    public static final long APPLICATION_DAYS = 7;
    /** Наибольшее число помнящихся исключённых; при переполнении забывается самый давний. */
    public static final int MAX_EXCLUDED = 32;
    /** Сколько игровых дней исключённый вступает только по заявке. */
    public static final long EXCLUSION_DAYS = 7;

    /** Как деревня принимает игроков. */
    public enum Mode { OPEN, APPLICATION }

    /** Заявка: UUID, последнее имя, день подачи (или принятия) и принята ли она мэром. */
    public record Applicant(UUID id, String name, long day, boolean approved) {
        public Applicant {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            if (name.length() > Membership.MAX_NAME) name = name.substring(0, Membership.MAX_NAME);
        }

        boolean expired(long today) { return today - day >= APPLICATION_DAYS || today < day; }
    }

    /** Исключённый игрок: UUID, имя и день исключения. */
    public record Excluded(UUID id, String name, long day) {
        public Excluded {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            if (name.length() > Membership.MAX_NAME) name = name.substring(0, Membership.MAX_NAME);
        }

        boolean expired(long today) { return today - day >= EXCLUSION_DAYS || today < day; }
    }

    public static final Admission DEFAULT = new Admission(Mode.OPEN, List.of(), List.of());
    private static final Comparator<Applicant> APPLICANT_ORDER = Comparator.comparingLong(Applicant::day).thenComparing(Applicant::id);
    private static final Comparator<Excluded> EXCLUDED_ORDER = Comparator.comparingLong(Excluded::day).thenComparing(Excluded::id);

    public Admission {
        Objects.requireNonNull(mode, "mode");
        applicants = dedupe(applicants, Applicant::id, APPLICANT_ORDER, MAX_APPLICANTS);
        excluded = dedupe(excluded, Excluded::id, EXCLUDED_ORDER, MAX_EXCLUDED);
    }

    /** По одной записи на UUID (последняя побеждает), детерминированный порядок, не больше {@code limit} самых новых. */
    private static <T> List<T> dedupe(List<T> values, Function<T, UUID> id, Comparator<T> order, int limit) {
        var byId = new java.util.LinkedHashMap<UUID, T>();
        for (var value : values) byId.put(id.apply(value), value);
        var sorted = byId.values().stream().sorted(order).toList();
        return sorted.size() > limit ? sorted.subList(sorted.size() - limit, sorted.size()) : sorted;
    }

    /** Без отличий от значения по умолчанию — хранить нечего. */
    public boolean isDefault() { return mode == Mode.OPEN && applicants.isEmpty() && excluded.isEmpty(); }

    public Admission withMode(Mode value) { return new Admission(value, applicants, excluded); }

    public Optional<Applicant> applicant(UUID id) { return applicants.stream().filter(entry -> entry.id().equals(id)).findFirst(); }

    public boolean excluded(UUID id) { return excluded.stream().anyMatch(entry -> entry.id().equals(id)); }

    /** Ожидающих ответа заявок (без принятых). */
    public long pending() { return applicants.stream().filter(entry -> !entry.approved()).count(); }

    public boolean full() { return applicants.size() >= MAX_APPLICANTS; }

    /** Нужна ли игроку заявка: деревня принимает по заявкам или он недавно исключён. Принятая заявка снимает требование. */
    public boolean needsApplication(UUID id) {
        if (applicant(id).filter(Applicant::approved).isPresent()) return false;
        return mode == Mode.APPLICATION || excluded(id);
    }

    /** Подать заявку (повторная подача обновляет имя и не сбрасывает принятие). */
    public Admission apply(UUID id, String name, long today) {
        var existing = applicant(id);
        var entry = existing.map(value -> new Applicant(id, name, value.day(), value.approved())).orElse(new Applicant(id, name, today, false));
        return new Admission(mode, with(applicants, entry, Applicant::id), excluded);
    }

    /** Принять заявку: игрок вступит при следующем {@code join} (или сразу, если он на сервере); срок считается заново. */
    public Admission approve(UUID id, long today) {
        var existing = applicant(id).orElseThrow(() -> new IllegalArgumentException("No application: " + id));
        return new Admission(mode, with(applicants, new Applicant(id, existing.name(), today, true), Applicant::id), excluded);
    }

    /** Убрать заявку (отклонена или отозвана). */
    public Admission withoutApplicant(UUID id) {
        return new Admission(mode, applicants.stream().filter(entry -> !entry.id().equals(id)).toList(), excluded);
    }

    /** Игрок вступил: его заявка и отметка исключения больше не нужны. */
    public Admission admitted(UUID id) {
        return new Admission(mode, applicants.stream().filter(entry -> !entry.id().equals(id)).toList(),
                excluded.stream().filter(entry -> !entry.id().equals(id)).toList());
    }

    /** Исключить: заявка снимается, игрок {@link #EXCLUSION_DAYS} дней вступает только по заявке. */
    public Admission exclude(UUID id, String name, long today) {
        return new Admission(mode, applicants.stream().filter(entry -> !entry.id().equals(id)).toList(),
                with(excluded, new Excluded(id, name, today), Excluded::id));
    }

    /** Снять истёкшие заявки и отметки исключения; тот же объект, если снимать нечего. */
    public Admission expire(long today) {
        if (applicants.stream().noneMatch(entry -> entry.expired(today)) && excluded.stream().noneMatch(entry -> entry.expired(today))) return this;
        return new Admission(mode, applicants.stream().filter(entry -> !entry.expired(today)).toList(),
                excluded.stream().filter(entry -> !entry.expired(today)).toList());
    }

    private static <T> List<T> with(List<T> list, T value, Function<T, UUID> id) {
        var result = new ArrayList<T>(list.stream().filter(entry -> !id.apply(entry).equals(id.apply(value))).toList());
        result.add(value);
        return result;
    }

    /**
     * Найти запись по имени игрока: точное совпадение без учёта регистра, иначе единственное начало имени. Пусто — нет
     * совпадения или оно неоднозначно.
     */
    public static <T> Optional<T> byName(List<T> values, Function<T, String> name, String query) {
        var wanted = query.trim().toLowerCase(Locale.ROOT);
        if (wanted.isEmpty()) return Optional.empty();
        var exact = values.stream().filter(value -> name.apply(value).toLowerCase(Locale.ROOT).equals(wanted)).toList();
        if (exact.size() == 1) return Optional.of(exact.getFirst());
        if (!exact.isEmpty()) return Optional.empty();
        var prefix = values.stream().filter(value -> name.apply(value).toLowerCase(Locale.ROOT).startsWith(wanted)).toList();
        return prefix.size() == 1 ? Optional.of(prefix.getFirst()) : Optional.empty();
    }
}

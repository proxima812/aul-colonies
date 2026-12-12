package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Совет мэров города (G14, docs/GOVERNANCE_PLAN.md): проект всего города из плана развития выбирают мэры участков большинством
 * голосов. При ничьей решает раис, если поселение входит в государство (G15), иначе мэр участка с колоколом («Устройство
 * власти»). Чистые правила без классов Minecraft; детерминированы: зависят только от входа.
 *
 * <p>Мэр голосует по характеру ({@link MayorPolicy#character}): хозяйственник — за мастерскую с печами, строитель — за
 * лесопилку, осторожный — за склад (запасы), торговец — по порядку плана. Если любимого проекта среди доступных нет — тоже по
 * порядку плана. У деревни совета нет: проект выбирается по порядку плана, как до G14.
 */
public final class Council {
    /** Проекты, о которых решает совет, в порядке плана развития. */
    public enum Project {
        WAREHOUSE("малый склад"), WORKSHOP("мастерская"), SAWMILL("лесопилка");

        private final String label;

        Project(String label) { this.label = label; }

        public String label() { return label; }
    }

    /** Мэр участка: номер участка, участок ли с колоколом и UUID мэра-жителя (при мэре-игроке — его NPC-заместителя). */
    public record Member(int district, boolean bell, UUID mayor) {
        public Member { Objects.requireNonNull(mayor, "mayor"); }
    }

    /** Голос мэра и его характер. */
    public record Vote(Member member, MayorPolicy.Character character, Project project) {}

    /**
     * Раис государства, в которое входит город: решает ничью по порядку своего характера. {@code character} — характер
     * раиса-жителя, а при раисе-игроке — решающего за него NPC (как у показателей поселения-члена).
     */
    public record Rais(String name, MayorPolicy.Character character) {
        public Rais {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(character, "character");
        }
    }

    /**
     * Решение совета: выбранный проект, голоса по участкам, подсчёт, была ли ничья и раис, который её решал (пусто — решал
     * мэр участка с колоколом или порядок плана).
     */
    public record Result(Project project, List<Vote> votes, Map<Project, Integer> tally, boolean tie, Optional<Rais> rais) {
        public Result {
            votes = List.copyOf(votes);
            tally = Map.copyOf(tally);
            Objects.requireNonNull(rais, "rais");
        }
    }

    private Council() {}

    /** Порядок проектов для мэра: любимый проект характера первым (если доступен), затем остальные по порядку плана. */
    public static List<Project> ranking(MayorPolicy.Character character, List<Project> candidates) {
        var order = candidates.stream().distinct().sorted().toList();
        var favourite = favourite(character);
        if (favourite.isEmpty() || !order.contains(favourite.get())) return order;
        var result = new ArrayList<Project>();
        result.add(favourite.get());
        order.stream().filter(project -> project != favourite.get()).forEach(result::add);
        return List.copyOf(result);
    }

    /** Любимый проект характера; у торговца его нет. */
    static Optional<Project> favourite(MayorPolicy.Character character) {
        return switch (character) {
            case STEWARD -> Optional.of(Project.WORKSHOP);
            case BUILDER -> Optional.of(Project.SAWMILL);
            case CAUTIOUS -> Optional.of(Project.WAREHOUSE);
            case TRADER -> Optional.empty();
        };
    }

    /** Решение совета города вне государства: ничью решает мэр участка с колоколом. */
    public static Optional<Result> decide(List<Project> candidates, List<Member> members) {
        return decide(candidates, members, Optional.empty());
    }

    /**
     * Решение совета среди доступных проектов; пусто, если проектов нет. Без мэров — первый проект по порядку плана. Ничья
     * решается порядком раиса ({@code rais}, если город в государстве), иначе мэра участка с колоколом (любимый проект среди
     * лидеров, затем порядок плана), а без него — порядком плана.
     */
    public static Optional<Result> decide(List<Project> candidates, List<Member> members, Optional<Rais> rais) {
        Objects.requireNonNull(candidates, "candidates");
        Objects.requireNonNull(members, "members");
        Objects.requireNonNull(rais, "rais");
        var order = candidates.stream().distinct().sorted().toList();
        if (order.isEmpty()) return Optional.empty();
        var sorted = members.stream().sorted(java.util.Comparator.comparingInt(Member::district)).toList();
        var votes = new ArrayList<Vote>();
        var tally = new EnumMap<Project, Integer>(Project.class);
        for (var member : sorted) {
            var character = MayorPolicy.character(member.mayor());
            var project = ranking(character, order).getFirst();
            votes.add(new Vote(member, character, project));
            tally.merge(project, 1, Integer::sum);
        }
        if (votes.isEmpty()) return Optional.of(new Result(order.getFirst(), votes, tally, false, Optional.empty()));
        int best = tally.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        var leaders = order.stream().filter(project -> tally.getOrDefault(project, 0) == best).toList();
        if (leaders.size() == 1) return Optional.of(new Result(leaders.getFirst(), votes, tally, false, Optional.empty()));
        var chair = votes.stream().filter(vote -> vote.member().bell()).findFirst();
        var tiebreak = rais.isPresent() ? ranking(rais.get().character(), order)
                : chair.map(vote -> ranking(vote.character(), order)).orElse(order);
        var project = tiebreak.stream().filter(leaders::contains).findFirst().orElseThrow();
        return Optional.of(new Result(project, votes, tally, true, rais));
    }

    /** Объяснение решения для {@code /aul village plan}: голоса по участкам и итог. */
    public static String describe(Result result) {
        if (result.votes().isEmpty()) return "совет мэров: мэров нет — " + result.project().label() + " по порядку плана";
        var parts = new ArrayList<String>();
        for (var vote : result.votes()) {
            parts.add("№" + vote.member().district() + (vote.member().bell() ? " (колокол, " : " (") + label(vote.character()) + ") — "
                    + vote.project().label());
        }
        var counts = new ArrayList<String>();
        for (var project : Project.values()) {
            int count = result.tally().getOrDefault(project, 0);
            if (count > 0) counts.add(project.label() + " " + count);
        }
        boolean chair = result.votes().stream().anyMatch(vote -> vote.member().bell());
        String decider = result.rais().map(rais -> "решает раис " + rais.name() + " (" + label(rais.character()) + "): ")
                .orElse(chair ? "решает мэр участка с колоколом: " : "по порядку плана: ");
        String outcome = result.tie()
                ? "ничья (" + String.join(", ", counts) + "), " + decider + result.project().label()
                : "большинство (" + String.join(", ", counts) + "): " + result.project().label();
        return "совет мэров: " + String.join(", ", parts) + "; " + outcome;
    }

    /** Название характера мэра. */
    public static String label(MayorPolicy.Character character) {
        return switch (character) {
            case STEWARD -> "хозяйственник";
            case BUILDER -> "строитель";
            case CAUTIOUS -> "осторожный";
            case TRADER -> "торговец";
        };
    }
}

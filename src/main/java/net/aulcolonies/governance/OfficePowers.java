package net.aulcolonies.governance;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Полномочия должности мэра-игрока (G4, docs/GOVERNANCE_PLAN.md): набор действий, которые игрок, избранный мэром деревни,
 * выполняет без прав оператора на территории своей деревни. Чистые правила без классов Minecraft. Оператор и так может всё
 * через {@code /aul village ...}; здесь решается только вопрос «может ли этот игрок управлять этой деревней как мэр».
 */
public final class OfficePowers {
    /** Действия мэра-игрока. */
    public enum Power {
        /** Смотреть, менять и сбрасывать приоритеты категорий (те же правила и хранение, что у оператора). */
        PRIORITIES,
        /** Смотреть последнее решение плана развития. */
        PLAN,
        /** Режим вступления, приём и отклонение заявок, исключение членов (G11). */
        MEMBERS,
        /** Смотреть налоги членов и задавать ставку налога в пределах (P12). */
        TAXES,
        /** Имя фракции одиночной деревни (G16); фракцию государства переименовывает раис-игрок. */
        FACTION,
        /** Дипломатия одиночной деревни (G17): союз, мир и вражда с другими фракциями; за государство решает раис-игрок. */
        DIPLOMACY
    }

    private static final Set<Power> MAYOR = EnumSet.allOf(Power.class);

    private OfficePowers() {}

    /** Полномочия держателя должности: все. */
    public static Set<Power> mayorPowers() { return Set.copyOf(MAYOR); }

    /**
     * Может ли игрок {@code actor} выполнить действие в деревне, где мэр-игрок — {@code mayorPlayer}. Пусто (мэр — житель
     * или выборов ещё не было) — нельзя никому; чужой игрок — нельзя.
     */
    public static boolean allows(Optional<UUID> mayorPlayer, UUID actor, Power power) {
        Objects.requireNonNull(mayorPlayer, "mayorPlayer");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(power, "power");
        return mayorPlayer.filter(actor::equals).isPresent() && MAYOR.contains(power);
    }
}

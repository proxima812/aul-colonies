package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageNames;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * Язык сообщений игроку на сервере: мод серверный, поэтому ванильный клиент не знает переводов мода. Сервер видит язык
 * клиента ({@code clientInformation().language()}) и выбирает русский текст для {@code ru_*}, иначе английский. Имена деревень
 * и жителей для нерусских клиентов пишутся латиницей. Без игрока (консоль) — русский, как вывод команд.
 */
public final class PlayerText {
    private PlayerText() {}

    public static boolean russian(Entity entity) {
        if (!(entity instanceof ServerPlayer player)) return true;
        var language = player.clientInformation().language();
        return language == null || language.startsWith("ru");
    }

    public static String t(Entity entity, String ru, String en) {
        return russian(entity) ? ru : en;
    }

    /** Строка в чат игроку на его языке ({@code ru} или {@code en}) цветом {@code color}. */
    public static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(t(player, ru, en)).withStyle(color));
    }

        /** Имя деревни в кавычках на языке игрока. */
    public static String village(Entity entity, VillageId id) {
        var name = VillageNames.village(id);
        return russian(entity) ? "«" + name + "»" : "\"" + VillageNames.latin(name) + "\"";
    }

    public static String citizen(Entity entity, String name) {
        return russian(entity) ? name : VillageNames.latin(name);
    }
}

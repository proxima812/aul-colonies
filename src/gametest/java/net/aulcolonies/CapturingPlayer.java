package net.aulcolonies;

import com.mojang.authlib.GameProfile;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Игрок Game Test с заданным языком клиента, который запоминает текст системных сообщений и строки над хотбаром вместо
 * отправки в сеть. В мир не добавляется: команды и обработчики мода видят его позицию, имя, вложения и настройки клиента.
 */
final class CapturingPlayer extends ServerPlayer {
    final List<String> messages = new ArrayList<>();

    CapturingPlayer(ServerLevel level, String name, String language) {
        super(level.getServer(), level, new GameProfile(UUID.randomUUID(), name), options(language));
    }

    /**
     * Игрок, вошедший на сервер, как мок-игрок Game Test: соединение поверх {@code EmbeddedChannel}, игрок в списке игроков
     * сервера и в мире — его видят рассылки мода (итоги выборов, строка при входе). Снять — {@link #leave}.
     */
    static CapturingPlayer joined(ServerLevel level, String name, String language) {
        var player = new CapturingPlayer(level, name, language);
        var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
        new io.netty.channel.embedded.EmbeddedChannel(connection);
        level.getServer().getPlayerList().placeNewPlayer(connection, player,
                net.minecraft.server.network.CommonListenerCookie.createInitial(player.getGameProfile(), false));
        return player;
    }

    void leave() {
        level().getServer().getPlayerList().remove(this);
    }

    static ClientInformation options(String language) {
        return new ClientInformation(language, 8, ChatVisiblity.FULL, true, 0, HumanoidArm.RIGHT, false, true, ParticleStatus.ALL);
    }

    /** Сообщения с прошлого вызова; список очищается. */
    List<String> take() {
        var result = List.copyOf(messages);
        messages.clear();
        return result;
    }

    @Override
    public void sendSystemMessage(Component message) { messages.add(message.getString()); }

    @Override
    public void sendSystemMessage(Component message, boolean overlay) { messages.add(message.getString()); }

    @Override
    public void displayClientMessage(Component message, boolean overlay) { messages.add(message.getString()); }

    /** Открытое окно запоминается строкой {@code menu: <заголовок>}; само окно открывается как обычно. */
    @Override
    public java.util.OptionalInt openMenu(net.minecraft.world.MenuProvider provider) {
        if (provider != null) messages.add("menu: " + provider.getDisplayName().getString());
        return super.openMenu(provider);
    }
}

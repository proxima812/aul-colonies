package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import net.aulcolonies.AulColoniesMod;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.HashMap;
import java.util.Map;

/**
 * Работа игрока на стройке деревни (P7): блок, поставленный игроком в открытую стройку точно по чертежу, засчитывается
 * ему как работа. Заработок копится у игрока (вложение {@code aul_colonies:wages}: поселение → поставленные блоки) и
 * выплачивается у прилавка склада изумрудами из того же сундука: {@link #BLOCKS_PER_EMERALD} блоков — один изумруд.
 * Каждые {@link #BLOCKS_PER_EMERALD} блоков дают и репутацию.
 */
public final class PlayerWork {
    public static final int BLOCKS_PER_EMERALD = 16;
    public static final AttachmentType<Map<String, Integer>> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "wages"),
            builder -> builder.persistent(Codec.unboundedMap(Codec.STRING, Codec.INT)).copyOnDeath());

    private PlayerWork() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    /** Вызывается после установки блока игроком из предмета. */
    public static void placed(ServerLevel level, BlockPos pos, ServerPlayer player) {
        var bootstrap = AulColoniesMod.bootstrap();
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled()) return;
        var village = session.get().citizens().constructions().contribution(level, pos).flatMap(id -> session.get().villages().find(id));
        if (village.isEmpty()) return;
        var key = village.get().id().value().toString();
        var wages = new HashMap<>(player.getAttachedOrElse(TYPE, Map.of()));
        int blocks = wages.getOrDefault(key, 0) + 1;
        wages.put(key, blocks);
        player.setAttached(TYPE, Map.copyOf(wages));
        if (blocks % BLOCKS_PER_EMERALD == 0) {
            VillageReputation.add(player, level, village.get(), 1, "помощь на стройке");
        } else {
            player.displayClientMessage(Component.literal("«" + VillageNames.village(village.get().id()) + "»: блоков на стройке "
                    + blocks + "; плата — у прилавка склада").withStyle(ChatFormatting.GRAY), true);
        }
    }

    /** Выплата у прилавка: сколько изумрудов заработано и есть в сундуке, переходит игроку; остаток долга сохраняется. */
    static void pay(ServerPlayer player, Village village, Container chest) {
        var key = village.id().value().toString();
        var wages = new HashMap<>(player.getAttachedOrElse(TYPE, Map.of()));
        int blocks = wages.getOrDefault(key, 0);
        int owed = blocks / BLOCKS_PER_EMERALD;
        if (owed == 0) return;
        int paid = 0;
        for (int slot = 0; slot < chest.getContainerSize() && paid < owed; slot++) {
            var stack = chest.getItem(slot);
            if (!stack.is(Items.EMERALD) || !stack.getComponentsPatch().isEmpty()) continue;
            int taken = Math.min(owed - paid, stack.getCount());
            stack.shrink(taken);
            paid += taken;
        }
        chest.setChanged();
        if (paid == 0) {
            player.sendSystemMessage(Component.literal("«" + VillageNames.village(village.id()) + "»: в этом сундуке нет изумрудов, чтобы заплатить за "
                    + blocks + " блоков на стройке.").withStyle(ChatFormatting.YELLOW));
            return;
        }
        var reward = new ItemStack(Items.EMERALD, paid);
        if (!player.getInventory().add(reward)) player.drop(reward, false);
        wages.put(key, blocks - paid * BLOCKS_PER_EMERALD);
        player.setAttached(TYPE, Map.copyOf(wages));
        player.sendSystemMessage(Component.literal("«" + VillageNames.village(village.id()) + "»: плата за работу на стройке — изумрудов: " + paid
                + "; осталось блоков в счёт: " + (blocks - paid * BLOCKS_PER_EMERALD))
                .withStyle(ChatFormatting.GREEN));
    }
}

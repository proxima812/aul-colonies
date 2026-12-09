package net.aulcolonies.integration.fabric;

import net.aulcolonies.AulColoniesMod;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageNames;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

import java.util.Locale;
import java.util.Set;

/**
 * Склад без команд (P3): сундук, переименованный на наковальне в «Склад», поставленный игроком на территории поселения,
 * регистрируется как контейнер деревни по тем же правилам, что {@code /aul warehouses containers add}.
 * Переименование — явное согласие игрока: обычные сундуки игроков складами не становятся.
 */
public final class NamedStorage {
    /** Имена без учёта регистра и пробелов по краям. */
    static final Set<String> NAMES = Set.of("склад", "склад деревни", "warehouse", "village storage");

    private NamedStorage() {}

    public static boolean storageName(ItemStack stack) {
        var name = stack.get(DataComponents.CUSTOM_NAME);
        return name != null && NAMES.contains(name.getString().strip().toLowerCase(Locale.ROOT));
    }

    /** Вызывается после установки блока игроком из предмета; всё, кроме именного сундука, пропускает. */
    public static void placed(ServerLevel level, BlockPos pos, ItemStack stack, ServerPlayer player) {
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CHEST)) return;
        if (!storageName(stack)) {
            extendPair(level, pos, state);
            return;
        }
        var bootstrap = AulColoniesMod.bootstrap();
        if (!bootstrap.config().general().enabled()) return;
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty()) return;
        var point = new VillageLocation(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ());
        var village = session.get().villages().findContaining(point);
        if (village.isEmpty()) {
            player.sendSystemMessage(Component.literal(PlayerText.t(player, "Здесь нет деревни: склад регистрируется только на территории поселения.",
                    "No village here: a warehouse chest only registers inside a village."))
                    .withStyle(ChatFormatting.GRAY));
            return;
        }
        var name = PlayerText.village(player, village.get().id());
        var result = SettlementContainers.register(level, village.get(), session.get().warehouses(), pos);
        String message = switch (result.outcome()) {
            case ADDED, REPLACED, UNCHANGED -> null;
            case FOREIGN_OWNER -> PlayerText.t(player, "сундук уже принадлежит другой деревне", "the chest already belongs to another village");
            case LIMIT -> PlayerText.t(player, "у деревни уже " + net.aulcolonies.warehouse.ContainerRegistry.MAX_PER_VILLAGE + " складских сундуков",
                    "the village already has " + net.aulcolonies.warehouse.ContainerRegistry.MAX_PER_VILLAGE + " warehouse chests");
            case GENERATED_WAREHOUSE -> PlayerText.t(player, "сундуки стеклянного склада учитываются и так", "glass warehouse chests are counted anyway");
            case OUTSIDE_TERRITORY -> PlayerText.t(player, "сундук на краю территории", "the chest is at the edge of the territory");
            default -> PlayerText.t(player, "склад сейчас не регистрируется", "the warehouse cannot be registered now")
                    + " (" + result.outcome().name().toLowerCase(Locale.ROOT) + ")";
        };
        if (message == null) {
            player.sendSystemMessage(Component.literal(PlayerText.t(player, "Сундук стал складом деревни " + name + ": жители берут отсюда материалы и сдают добычу.",
                    "The chest is now a warehouse of " + name + ": villagers take materials from it and store their harvest."))
                    .withStyle(ChatFormatting.GREEN));
        } else {
            player.sendSystemMessage(Component.literal(name + ": " + message + ".").withStyle(ChatFormatting.YELLOW));
        }
    }

    /**
     * Любой сундук, приставленный к складскому одиночному, делает его двойным: регистрация расширяется на пару,
     * иначе вторая половина осталась бы вне учёта.
     */
    private static void extendPair(ServerLevel level, BlockPos pos, net.minecraft.world.level.block.state.BlockState state) {
        if (state.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == net.minecraft.world.level.block.state.properties.ChestType.SINGLE) return;
        var session = AulColoniesMod.bootstrap().session(level.getServer());
        if (session.isEmpty() || !session.get().warehouses().writable()) return;
        var partner = pos.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(state));
        var dimension = level.dimension().identifier().toString();
        var owner = session.get().warehouses().containers().at(new VillageLocation(dimension, partner.getX(), partner.getY(), partner.getZ()));
        if (owner.isEmpty()) return;
        session.get().villages().find(new net.aulcolonies.village.VillageId(owner.get().villageId()))
                .ifPresent(village -> SettlementContainers.register(level, village, session.get().warehouses(), pos));
    }
}

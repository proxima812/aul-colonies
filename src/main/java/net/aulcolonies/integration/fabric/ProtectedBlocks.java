package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.protection.ProtectedPositions;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;

/**
 * Координаты брёвен, поставленных игроком (в будущем — строителем мода). Хранятся во вложении чанка
 * Fabric Data Attachment API и сохраняются вместе с чанком, без изменения схемы VillageSavedData.
 * Как только на отмеченном месте оказывается не бревно, отметка снимается.
 */
public final class ProtectedBlocks {
    private static final Codec<ProtectedPositions> CODEC = Codec.LONG_STREAM.xmap(
            stream -> ProtectedPositions.of(stream.toArray()), positions -> Arrays.stream(positions.toArray()));
    public static final AttachmentType<ProtectedPositions> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "protected_blocks"), builder -> builder.persistent(CODEC));

    private ProtectedBlocks() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    public static boolean protects(BlockState state) {
        return state.is(BlockTags.LOGS);
    }

    /** Отмечает бревно на загруженной позиции; false, если блок не бревно или лимит чанка исчерпан. */
    public static boolean mark(ServerLevel level, BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || !protects(chunk.getBlockState(pos))) return false;
        var current = chunk.getAttachedOrElse(TYPE, ProtectedPositions.empty());
        long key = pos.asLong();
        var updated = current.with(key);
        if (updated == current) {
            if (current.contains(key)) return true;
            ModConstants.LOGGER.warn("[AUL Colonies] Protected block limit {} reached in chunk {}", ProtectedPositions.MAX_PER_CHUNK, chunk.getPos());
            return false;
        }
        chunk.setAttached(TYPE, updated);
        return true;
    }

    /** Неизвестное состояние недоступного чанка считается защищённым. */
    public static boolean isProtected(ServerLevel level, BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return true;
        var positions = chunk.getAttached(TYPE);
        return positions != null && positions.contains(pos.asLong());
    }

    /** Вызывается из {@link LevelChunk#setBlockState} после фактической смены блока. */
    public static void blockChanged(LevelChunk chunk, BlockPos pos, BlockState current) {
        if (protects(current)) return;
        var positions = chunk.getAttached(TYPE);
        if (positions == null) return;
        var updated = positions.without(pos.asLong());
        if (updated != positions) chunk.setAttached(TYPE, updated.isEmpty() ? null : updated);
    }
}
